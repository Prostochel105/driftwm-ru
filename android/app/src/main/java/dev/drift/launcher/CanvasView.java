package dev.drift.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Draws the display list produced by the Rust core. One View for the whole
 * canvas: cards are drawn, not instantiated, and cards outside the screen never
 * reach this class (the core culls them). Everything is drawn in dp.
 *
 * Display list layout (must match rust/src/render.rs):
 *   header[21], cards[n * 7], links[n * 4], ui[n * 7]
 */
final class CanvasView extends View {
    interface Host {
        /** Main thread; events emitted by the core (launch, drawer, ...). */
        void onCoreEvents(List<String> events);

        /** Main thread; the number of on-screen cards changed. */
        void onCardsVisibilityChanged(int visible, int total);
    }

    private static final int HEADER = 21;
    private static final int CARD_STRIDE = 7;
    private static final int LINK_STRIDE = 4;
    private static final int UI_STRIDE = 7;

    private static final int CARD_SELECTED = 1;
    private static final int CARD_DRAGGING = 2;
    private static final int CARD_UNAVAILABLE = 4;
    private static final int CARD_SNAP = 8 | 16;
    private static final int CARD_NO_PREVIEW = 32;

    private static final int UI_PRESSED = 1;
    private static final int UI_FILLED = 2;
    private static final int UI_DRAG_OVER = 4;
    private static final int UI_DRAG_SOURCE = 8;

    /** Upper bound on dock slots; the core may use fewer. */
    private static final int MAX_SLOTS = 8;

    private static final int SNAP = 0xFF5ED6A0;
    private static final int[] GROUP = {
        0xFFE5766B, 0xFFE8B05C, 0xFF8FCB6A, 0xFF5DBFB4, 0xFF6C9BE8, 0xFFB58CE0
    };

    private static final String[] TOOL_LABEL = {"Center", "Group", "Pin", "Remove", "Preview"};

    private final float density;
    private Appearance ap = Appearance.defaults();
    private Appearance.Palette pal = ap.pal;
    private BitmapShader tileShader;
    private final Matrix tileMatrix = new Matrix();
    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint bgPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final IconCache icons;
    private final ThumbCache thumbs;
    private Host host;

    private float[] list = new float[4096];
    private int tableVersion = Integer.MIN_VALUE;
    private int lastVisibleCards = -1;
    private int lastTotalCards = -1;
    private final ArrayList<String> keys = new ArrayList<>();
    private final ArrayList<String> labels = new ArrayList<>();
    private final ArrayList<Boolean> available = new ArrayList<>();
    /** Package part of each card key, so drawing does not allocate a substring per frame. */
    private final ArrayList<String> packages = new ArrayList<>();
    /** Dock slot contents, from the string table: a plain app or a folder. */
    private final String[] slotApp = new String[MAX_SLOTS];
    private final String[] slotFolderName = new String[MAX_SLOTS];
    private final String[][] slotFolderApps = new String[MAX_SLOTS][];

    private int insetL, insetT, insetR, insetB;
    private final ArrayList<String> pendingEvents = new ArrayList<>();
    private final Runnable deliverEvents = this::deliver;

    // The dot grid used to be rebuilt as thousands of points every frame. A
    // repeating bitmap shader draws the same grid in one call, which is the
    // difference between ~30 and a solid 60 fps while panning on mid-range phones.
    private final Paint dotShaderPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix dotMatrix = new Matrix();
    private BitmapShader dotShader;
    private float dotTileSpacing = -1f;
    private float dotTileRadius = -1f;
    private int dotTileColor = 0;

    // Blur shadows (Paint.setShadowLayer) cost a separate blur per card per frame.
    // A translucent rounded rect drawn under the card looks nearly the same and
    // is one cheap primitive.
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowDragPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    // Allocated once: creating a DashPathEffect inside onDraw for every empty
    // dock slot caused GC pressure on every pan frame.
    private final DashPathEffect emptyDash = new DashPathEffect(new float[] {4f, 4f}, 0f);
    private final Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardDragPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centered = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint left = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    // A shader clipped to a rounded rect replaces clipPath+saveLayer per preview
    // card. Thumbnails are finite (one per package), so the shader cache is bounded.
    private final java.util.HashMap<Bitmap, BitmapShader> previewShaders = new java.util.HashMap<>();
    private final Paint previewPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix previewMatrix = new Matrix();
    private final RectF r = new RectF();
    private final RectF r2 = new RectF();
    private final android.graphics.Rect srcRect = new android.graphics.Rect();
    private final Path path = new Path();

    // Restrained drag feedback: a slight lift while held, then a short glide into
    // the slot. No spring and no overshoot.
    private static final long LIFT_MS = 120L;
    private static final long SNAP_MS = 170L;
    private static final float LIFT_SCALE = 0.05f;
    private static final float LIFT_RISE_DP = 3.0f;

    // Tracked by key, not by list index: dragging reorders the cards, and an
    // index captured one frame earlier can already point at a different card.
    private String dragKey;
    private long dragStartMs;
    private boolean dragWasGroup;
    private float dragX, dragY;
    private String snapKey;
    private long snapStartMs;
    private float snapFromX, snapFromY;

    CanvasView(Context context, IconCache icons, ThumbCache thumbs) {
        super(context);
        this.icons = icons;
        this.thumbs = thumbs;
        density = context.getResources().getDisplayMetrics().density;
        setFocusable(true);
        setFocusableInTouchMode(false);

        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        shadowPaint.setColor(0x3D000000);
        shadowDragPaint.setColor(0x66000000);
        centered.setTextAlign(Paint.Align.CENTER);
        left.setTextAlign(Paint.Align.LEFT);
        applyAppearance();
    }

    void setAppearance(Appearance a) {
        ap = a;
        pal = a.pal;
        tileShader = null;
        if (a.source == Appearance.SOURCE_IMAGE && a.bitmap != null && a.imageMode == Appearance.IMAGE_INFINITE) {
            tileShader = new BitmapShader(a.bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
            tilePaint.setShader(tileShader);
        } else {
            tilePaint.setShader(null);
        }
        applyAppearance();
        invalidate();
    }

    private void applyAppearance() {
        cardPaint.setColor(pal.card);
        cardDragPaint.setColor(pal.cardDrag);
        centered.setColor(pal.text);
        left.setColor(pal.text);
    }

    void setHost(Host h) {
        host = h;
    }

    void setInsets(int l, int t, int rr, int b) {
        insetL = l;
        insetT = t;
        insetR = rr;
        insetB = b;
        pushViewport();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        pushViewport();
    }

    private void pushViewport() {
        if (getWidth() <= 0 || getHeight() <= 0) return;
        Native.setViewport(getWidth(), getHeight(), density, insetL, insetT, insetR, insetB);
        invalidate();
    }

    // ---- input -----------------------------------------------------------------

    @Override public boolean onTouchEvent(MotionEvent e) {
        long t = e.getEventTime();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                // A previous gesture can leave a stale pointer in the core (a lost
                // UP, e.g. the system stole the touch). A fresh DOWN must start clean:
                // cancel first, otherwise the core ignores this tap because it thinks
                // the pointer id is still down — the home screen appears frozen until
                // an app round-trip delivers ACTION_CANCEL.
                send(3, e, 0, t);
                send(0, e, 0, t);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                send(0, e, e.getActionIndex(), t);
                break;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < e.getPointerCount(); i++) send(1, e, i, t);
                break;
            case MotionEvent.ACTION_POINTER_UP:
                send(2, e, e.getActionIndex(), t);
                break;
            case MotionEvent.ACTION_UP:
                send(2, e, e.getActionIndex(), t);
                break;
            case MotionEvent.ACTION_CANCEL:
                send(3, e, 0, t);
                break;
            default:
                return true;
        }
        invalidate();
        return true;
    }

    private static void send(int kind, MotionEvent e, int index, long t) {
        Native.touch(kind, e.getPointerId(index), e.getX(index), e.getY(index), t);
    }

    // ---- drawing ---------------------------------------------------------------

    @Override protected void onDraw(Canvas c) {
        Perf.firstDraw();
        long now = SystemClock.uptimeMillis();
        boolean more = Native.tick(now);
        long renderStart = System.nanoTime();
        int n = Native.render(list);
        Perf.frame(System.nanoTime() - renderStart);
        if (n > list.length) {
            list = new float[n + 2048];
            n = Native.render(list);
        }
        if (n < HEADER) {
            c.drawColor(ap.bg);
            return;
        }
        long drawStart = System.nanoTime();
        drawBackground(c);
        int version = (int) list[0];
        if (version != tableVersion) {
            refreshTable();
            tableVersion = version;
        }

        float d = density;
        c.save();
        c.scale(d, d);
        if (ap.source != Appearance.SOURCE_IMAGE) drawDots(c); // a picture replaces colours and dots
        int nCards = (int) list[6];
        int nLinks = (int) list[7];
        int nUi = (int) list[8];
        notifyCardVisibility(nCards);
        updateDragAnimation(nCards, now);
        int linkBase = HEADER + nCards * CARD_STRIDE;
        int uiBase = linkBase + nLinks * LINK_STRIDE;
        drawLinks(c, linkBase, nLinks);
        for (int i = 0; i < nCards; i++) {
            drawCard(c, HEADER + i * CARD_STRIDE, now);
        }
        drawUi(c, uiBase, nUi);
        c.restore();
        Perf.draw(System.nanoTime() - drawStart);

        for (String ev; (ev = Native.pollEvent()) != null; ) {
            pendingEvents.add(ev);
        }
        if (!pendingEvents.isEmpty()) {
            post(deliverEvents);
        }
        boolean animating = snapKey != null
            || (dragKey != null && now - dragStartMs < LIFT_MS);
        if (more || animating) {
            postInvalidateOnAnimation();
        }
    }

    private void deliver() {
        if (pendingEvents.isEmpty() || host == null) return;
        ArrayList<String> batch = new ArrayList<>(pendingEvents);
        pendingEvents.clear();
        host.onCoreEvents(batch);
        invalidate();
    }

    /** Only fires when the numbers change; the host decides whether to show the banner. */
    private void notifyCardVisibility(int visible) {
        int total = keys.size();
        if (visible == lastVisibleCards && total == lastTotalCards) return;
        lastVisibleCards = visible;
        lastTotalCards = total;
        if (host != null) host.onCardsVisibilityChanged(visible, total);
    }

    /**
     * Tracks the dragged card across frames and starts the short glide after it is
     * released. A group is left alone: its members are separate cards, so lifting
     * or gliding only the anchor would pull the stack apart. Group moves stay rigid.
     */
    private void updateDragAnimation(int nCards, long now) {
        String foundKey = null;
        int foundBase = -1;
        for (int i = 0; i < nCards; i++) {
            int b = HEADER + i * CARD_STRIDE;
            if (((int) list[b + 5] & CARD_DRAGGING) != 0) {
                foundKey = keyAt((int) list[b]);
                foundBase = b;
                break;
            }
        }
        if (foundKey != null) {
            if (!foundKey.equals(dragKey)) {
                dragKey = foundKey;
                dragStartMs = now;
                dragWasGroup = list[foundBase + 6] >= 0f;
            }
            dragX = list[foundBase + 1];
            dragY = list[foundBase + 2];
            snapKey = null; // picked up again before the glide ended
            return;
        }
        if (dragKey != null) {
            // Dropping next to another card forms a group. Then every member is
            // placed immediately, so gliding only this card would tear the stack.
            if (!dragWasGroup && !isGrouped(nCards, dragKey)) {
                snapKey = dragKey;
                snapStartMs = now;
                snapFromX = dragX;
                snapFromY = dragY;
            }
            dragKey = null;
        }
        if (snapKey != null && now - snapStartMs >= SNAP_MS) {
            snapKey = null;
        }
    }

    /** True when the card is drawn as part of a group right now. */
    private boolean isGrouped(int nCards, String key) {
        for (int i = 0; i < nCards; i++) {
            int b = HEADER + i * CARD_STRIDE;
            if (key.equals(keyAt((int) list[b]))) {
                return (int) list[b + 6] >= 0;
            }
        }
        return false;
    }

    private String keyAt(int idx) {
        return idx >= 0 && idx < keys.size() ? keys.get(idx) : null;
    }

    private static float easeOut(float t) {
        float inv = 1f - Math.max(0f, Math.min(1f, t));
        return 1f - inv * inv * inv;
    }

    private void refreshTable() {
        keys.clear();
        labels.clear();
        available.clear();
        packages.clear();
        Arrays.fill(slotApp, null);
        Arrays.fill(slotFolderName, null);
        Arrays.fill(slotFolderApps, null);
        String table = Native.stringTable();
        if (table == null) return;
        for (String line : table.split("\n")) {
            String[] p = line.split("\t", -1);
            if (p.length >= 4 && p[0].equals("c")) {
                keys.add(p[1]);
                labels.add(p[2]);
                available.add(p[3].equals("1"));
                packages.add(ThumbStore.packageOf(p[1]));
            } else if (p.length >= 3 && p[0].equals("d")) {
                try {
                    int slot = Integer.parseInt(p[1]);
                    if (slot >= 0 && slot < slotApp.length) slotApp[slot] = p[2];
                } catch (NumberFormatException ignored) {
                    // malformed record: leave the slot empty
                }
            } else if (p.length >= 3 && p[0].equals("f")) {
                try {
                    int slot = Integer.parseInt(p[1]);
                    if (slot >= 0 && slot < slotFolderName.length) {
                        slotFolderName[slot] = p[2];
                        slotFolderApps[slot] = Arrays.copyOfRange(p, 3, p.length);
                    }
                } catch (NumberFormatException ignored) {
                    // malformed record: leave the slot empty
                }
            }
        }
    }

    /** Plain colour, a picture fixed to the screen, or a picture tiled on the canvas. */
    private void drawBackground(Canvas c) {
        Bitmap bmp = ap.source == Appearance.SOURCE_IMAGE ? ap.bitmap : null;
        if (bmp == null) {
            c.drawColor(ap.bg);
        } else if (ap.imageMode == Appearance.IMAGE_INFINITE && tileShader != null) {
            drawTiled(c, bmp);
        } else {
            drawStatic(c, bmp);
        }
    }

    /** Fixed to the screen like ordinary wallpaper: center-cropped, ignores the camera. */
    private void drawStatic(Canvas c, Bitmap bmp) {
        float vw = getWidth();
        float vh = getHeight();
        float bw = bmp.getWidth();
        float bh = bmp.getHeight();
        float k = Math.max(vw / bw, vh / bh);
        float sw = vw / k;
        float sh = vh / k;
        int sx = Math.round((bw - sw) / 2f);
        int sy = Math.round((bh - sh) / 2f);
        srcRect.set(Math.max(0, sx), Math.max(0, sy),
            Math.min(bmp.getWidth(), Math.round(sx + sw)), Math.min(bmp.getHeight(), Math.round(sy + sh)));
        r2.set(0f, 0f, vw, vh);
        c.drawBitmap(bmp, srcRect, r2, bgPaint);
    }

    /**
     * Pinned to the canvas: one bitmap pixel is one screen pixel at zoom 1, the grid starts at the
     * canvas origin like the dots do, so panning moves it with the cards and zooming scales it.
     * The origin arrives as high + low floats and is reduced modulo the tile in double precision,
     * so the picture does not jitter far from the origin.
     */
    private void drawTiled(Canvas c, Bitmap bmp) {
        float zoom = list[1];
        double pitchX = bmp.getWidth() * (double) zoom;
        double pitchY = bmp.getHeight() * (double) zoom;
        if (pitchX < 2.0 || pitchY < 2.0) { // tiles smaller than a couple of pixels: show their mean colour
            c.drawColor(ap.avg);
            return;
        }
        double ox = ((double) list[17] + list[18]) * density;
        double oy = ((double) list[19] + list[20]) * density;
        double tx = ox % pitchX;
        double ty = oy % pitchY;
        tileMatrix.setScale(zoom, zoom);
        tileMatrix.postTranslate((float) tx, (float) ty);
        tileShader.setLocalMatrix(tileMatrix);
        c.drawRect(0f, 0f, getWidth(), getHeight(), tilePaint);
    }

    /**
     * One repeating tile instead of a per-frame array of every dot on screen.
     * The core sends spacing and offset in dp; the canvas is already scaled by
     * density here, so the shader maps tile pixels back to dp with 1/density.
     */
    private void drawDots(Canvas c) {
        float spacing = list[2];
        if (spacing < 1f) return;
        float radius = list[5];
        int color = ap.dot;
        if (dotShader == null || spacing != dotTileSpacing
                || radius != dotTileRadius || color != dotTileColor) {
            buildDotTile(spacing, radius, color);
        }
        dotMatrix.setScale(1f / density, 1f / density);
        // The circle sits in the middle of the tile; put that middle on (ox, oy).
        dotMatrix.postTranslate(list[3] - spacing / 2f, list[4] - spacing / 2f);
        dotShader.setLocalMatrix(dotMatrix);
        c.drawRect(0f, 0f, getWidth() / density, getHeight() / density, dotShaderPaint);
    }

    private void buildDotTile(float spacing, float radius, int color) {
        int px = Math.max(2, Math.round(spacing * density));
        Bitmap tile = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas bc = new Canvas(tile);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.FILL);
        bc.drawCircle(px / 2f, px / 2f, Math.max(0.75f, radius * density), p);
        dotShader = new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
        dotShaderPaint.setShader(dotShader);
        dotTileSpacing = spacing;
        dotTileRadius = radius;
        dotTileColor = color;
    }

    private void drawLinks(Canvas c, int base, int n) {
        stroke.setColor((pal.accent & 0x00FFFFFF) | 0x66000000);
        stroke.setStrokeWidth(2.5f);
        for (int i = 0; i < n; i++) {
            int b = base + i * LINK_STRIDE;
            c.drawLine(list[b], list[b + 1], list[b + 2], list[b + 3], stroke);
        }
    }

    private void drawCard(Canvas c, int b, long now) {
        int idx = (int) list[b];
        float x = list[b + 1];
        float y = list[b + 2];
        float w = list[b + 3];
        float h = list[b + 4];
        int flags = (int) list[b + 5];
        int group = (int) list[b + 6];
        String key = idx >= 0 && idx < keys.size() ? keys.get(idx) : null;
        boolean unavailable = (flags & CARD_UNAVAILABLE) != 0;
        boolean dragging = (flags & CARD_DRAGGING) != 0;
        boolean selected = (flags & CARD_SELECTED) != 0;
        boolean activeDrag = dragging && key != null && key.equals(dragKey);
        boolean lift = activeDrag && !dragWasGroup;
        boolean settling = key != null && key.equals(snapKey);

        float dx = 0f;
        float dy = 0f;
        float scale = 1f;
        if (lift) {
            float e = easeOut((now - dragStartMs) / (float) LIFT_MS);
            dy = -LIFT_RISE_DP * e;
            scale = 1f + LIFT_SCALE * e;
        } else if (settling) {
            float left = 1f - easeOut((now - snapStartMs) / (float) SNAP_MS);
            dx = (snapFromX - x) * left;
            dy = (snapFromY - y) * left - LIFT_RISE_DP * left;
            scale = 1f + LIFT_SCALE * left;
        }
        boolean elevated = activeDrag || settling;
        boolean transformed = dx != 0f || dy != 0f || scale != 1f;
        if (transformed) {
            c.save();
            if (dx != 0f || dy != 0f) c.translate(dx, dy);
            if (scale != 1f) {
                float cx = x + w / 2f;
                float cy = y + h / 2f;
                c.translate(cx, cy);
                c.scale(scale, scale);
                c.translate(-cx, -cy);
            }
        }

        float rad = Math.min(w, h) * 0.16f;
        // Cheap painted shadow instead of a per-card blur.
        if (!elevated) {
            float grow = 1.2f;
            float drop = 2.5f;
            r.set(x - grow, y - grow + drop, x + w + grow, y + h + grow + drop);
            c.drawRoundRect(r, rad + grow, rad + grow, shadowPaint);
        }
        r.set(x, y, x + w, y + h);
        c.drawRoundRect(r, rad, rad, elevated ? cardDragPaint : cardPaint);

        int border = pal.stroke;
        float bw = 1f;
        if (group >= 0) {
            border = GROUP[group % GROUP.length];
            bw = 1.5f;
        }
        if ((flags & CARD_SNAP) != 0) {
            border = SNAP;
            bw = 2.5f;
        }
        if (selected) {
            border = pal.accent;
            bw = 2.5f;
        }
        stroke.setColor(border);
        stroke.setStrokeWidth(bw);
        c.drawRoundRect(r, rad, rad, stroke);

        String label = idx >= 0 && idx < labels.size() ? labels.get(idx) : "";
        String pkg = idx >= 0 && idx < packages.size() ? packages.get(idx) : null;

        int alpha = unavailable ? 90 : 255;
        Bitmap shot = key == null || (flags & CARD_NO_PREVIEW) != 0 ? null : thumbs.get(pkg);
        Bitmap icon = key == null ? null : icons.get(key);
        if (shot != null) {
            drawPreview(c, shot, x, y, w, h, rad, alpha);
            // Small icon badge and a label strip keep the app identifiable.
            float badge = Math.min(w * 0.26f, 26f);
            if (icon != null && badge >= 8f) {
                fill.setColor(pal.scrim);
                c.drawCircle(x + badge * 0.85f, y + badge * 0.85f, badge * 0.78f, fill);
                bitmapPaint.setAlpha(alpha);
                r2.set(x + badge * 0.2f, y + badge * 0.2f, x + badge * 1.5f, y + badge * 1.5f);
                c.drawBitmap(icon, null, r2, bitmapPaint);
            }
            float ts = Math.min(h * 0.075f, w * 0.14f);
            if (ts >= 6.5f) {
                float strip = ts * 2.1f;
                fill.setColor(pal.strip);
                drawBottomStrip(c, x, y + h - strip, x + w, y + h, rad, fill);
                drawLabel(c, label, x, w, y + h - strip + ts * 1.45f, ts, unavailable ? pal.textDim : pal.text);
            }
        } else {
            // No preview captured yet: icon + name, centered.
            float iconSize = Math.min(w * 0.56f, h * 0.56f);
            float ix = x + (w - iconSize) / 2f;
            float ts = Math.min(h * 0.125f, w * 0.14f);
            float block = iconSize + (ts >= 6.5f ? ts * 1.9f : 0f);
            float iy = y + (h - block) / 2f;
            if (icon != null) {
                bitmapPaint.setAlpha(alpha);
                r2.set(ix, iy, ix + iconSize, iy + iconSize);
                c.drawBitmap(icon, null, r2, bitmapPaint);
            } else {
                fill.setColor(pal.placeholder);
                c.drawCircle(ix + iconSize / 2f, iy + iconSize / 2f, iconSize / 2f, fill);
            }
            if (ts >= 6.5f) {
                drawLabel(c, label, x, w, iy + iconSize + ts * 1.45f, ts, unavailable ? pal.textDim : pal.text);
            }
        }
        if (unavailable) {
            // Uninstalled/disabled app: keep the card, mark it, let the user remove it.
            float br = Math.max(5f, w * 0.1f);
            fill.setColor(0xFFE5766B);
            c.drawCircle(x + w - br - 3f, y + br + 3f, br, fill);
            fill.setColor(pal.ink);
            float s = br * 0.45f;
            stroke.setColor(pal.ink);
            stroke.setStrokeWidth(Math.max(1.2f, br * 0.22f));
            float cx = x + w - br - 3f;
            float cy = y + br + 3f;
            c.drawLine(cx - s, cy - s, cx + s, cy + s, stroke);
            c.drawLine(cx - s, cy + s, cx + s, cy - s, stroke);
        }
        if (transformed) c.restore();
    }

    /**
     * Draws the preview centre-cropped into the card. The shader is clipped by
     * drawRoundRect itself, so there is no per-card clipPath/saveLayer — the main
     * reason a canvas full of previews dropped to 30 fps.
     */
    private void drawPreview(Canvas c, Bitmap shot, float x, float y, float w, float h, float rad, int alpha) {
        float bw = shot.getWidth();
        float bh = shot.getHeight();
        float cardAspect = w / h;
        int sw;
        int sh;
        if (bw / bh > cardAspect) { // image wider than the card: trim the sides
            sh = (int) bh;
            sw = Math.max(1, Math.round(bh * cardAspect));
        } else { // taller than the card: keep the top, trim the bottom
            sw = (int) bw;
            sh = Math.max(1, Math.round(bw / cardAspect));
        }
        srcRect.set((int) ((bw - sw) / 2f), 0, (int) ((bw - sw) / 2f) + sw, sh);

        BitmapShader shader = previewShaders.get(shot);
        if (shader == null) {
            shader = new BitmapShader(shot, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            previewShaders.put(shot, shader);
        }
        float sx = w / (float) srcRect.width();
        float sy = h / (float) srcRect.height();
        previewMatrix.setScale(sx, sy);
        previewMatrix.postTranslate(x - srcRect.left * sx, y - srcRect.top * sy);
        shader.setLocalMatrix(previewMatrix);
        previewPaint.setShader(shader);
        previewPaint.setAlpha(alpha);
        r2.set(x, y, x + w, y + h);
        c.drawRoundRect(r2, rad, rad, previewPaint);
        // Keep the shader attached: clearing it here made the hardware renderer
        // rebuild the paint twice for every preview card on every frame.
    }

    /** Bottom label strip with only the two lower corners rounded — no clip path. */
    private void drawBottomStrip(Canvas c, float l, float t, float rr, float b, float rad, Paint paint) {
        float radius = Math.min(rad, Math.min((b - t) * 0.5f, (rr - l) * 0.5f));
        path.rewind();
        path.moveTo(l, t);
        path.lineTo(rr, t);
        path.lineTo(rr, b - radius);
        path.quadTo(rr, b, rr - radius, b);
        path.lineTo(l + radius, b);
        path.quadTo(l, b, l, b - radius);
        path.close();
        c.drawPath(path, paint);
    }

    /** Single-line label; ellipsized without allocating. */
    private void drawLabel(Canvas c, String text, float x, float w, float baseline, float size, int color) {
        centered.setTextSize(size);
        left.setTextSize(size);
        centered.setColor(color);
        left.setColor(color);
        float avail = w * 0.88f;
        if (centered.measureText(text) <= avail) {
            c.drawText(text, x + w / 2f, baseline, centered);
            return;
        }
        float dots = left.measureText("…");
        int count = left.breakText(text, true, Math.max(0f, avail - dots), null);
        float x0 = x + w * 0.06f;
        c.drawText(text, 0, count, x0, baseline, left);
        c.drawText("…", x0 + left.measureText(text, 0, count), baseline, left);
    }

    private void drawUi(Canvas c, int base, int n) {
        float px = list[9], py = list[10], pw = list[11], ph = list[12];
        r.set(px, py, px + pw, py + ph);
        fill.setColor(pal.pill);
        c.drawRoundRect(r, ph * 0.4f, ph * 0.4f, fill);
        stroke.setColor(pal.stroke);
        stroke.setStrokeWidth(1f);
        c.drawRoundRect(r, ph * 0.4f, ph * 0.4f, stroke);

        float dockDragSlot = list[13];
        float dockDragX = list[15];
        float slotSize = 0f;

        for (int i = 0; i < n; i++) {
            int b = base + i * UI_STRIDE;
            int kind = (int) list[b];
            int slot = (int) list[b + 1];
            float x = list[b + 2], y = list[b + 3], w = list[b + 4], h = list[b + 5];
            int flags = (int) list[b + 6];
            boolean pressed = (flags & UI_PRESSED) != 0;
            r.set(x, y, x + w, y + h);
            switch (kind) {
                case 0:
                    slotSize = w;
                    drawSlot(c, slot, flags);
                    break;
                case 1:
                    drawDrawerButton(c, pressed);
                    break;
                case 2:
                case 3:
                    drawNavButton(c, kind, pressed);
                    break;
                case 9:
                    drawCardButton(c, (flags & UI_FILLED) != 0);
                    break;
                default:
                    drawTool(c, kind - 4, pressed, (flags & UI_FILLED) != 0);
                    break;
            }
        }

        if (dockDragSlot >= 0f && slotSize > 0f) {
            Bitmap icon = slotIcon((int) dockDragSlot);
            float s = slotSize * 1.1f;
            float cx = dockDragX;
            float cy = py + ph / 2f;
            if (icon != null) {
                bitmapPaint.setAlpha(255);
                r2.set(cx - s / 2f, cy - s / 2f, cx + s / 2f, cy + s / 2f);
                c.drawBitmap(icon, null, r2, bitmapPaint);
            }
        }
    }

    private void drawSlot(Canvas c, int slot, int flags) {
        // r holds the slot rect
        boolean pressed = (flags & UI_PRESSED) != 0;
        boolean filled = (flags & UI_FILLED) != 0;
        float cx = r.centerX(), cy = r.centerY();
        float s = r.width() * (pressed ? 0.8f : 0.9f);
        if ((flags & UI_DRAG_OVER) != 0) {
            stroke.setColor(pal.accent);
            stroke.setStrokeWidth(2f);
            c.drawRoundRect(r, r.width() * 0.28f, r.width() * 0.28f, stroke);
        }
        String folderName = slot >= 0 && slot < slotFolderName.length ? slotFolderName[slot] : null;
        if (folderName != null) {
            drawFolder(c, slot, pressed, flags);
            return;
        }
        if (filled) {
            Bitmap icon = slotIcon(slot);
            bitmapPaint.setAlpha((flags & UI_DRAG_SOURCE) != 0 ? 70 : 255);
            if (icon != null) {
                r2.set(cx - s / 2f, cy - s / 2f, cx + s / 2f, cy + s / 2f);
                c.drawBitmap(icon, null, r2, bitmapPaint);
            } else {
                fill.setColor(pal.placeholder);
                c.drawCircle(cx, cy, s / 2f, fill);
            }
        } else {
            // Empty slot: dashed outline with a plus; tapping it opens the app list.
            stroke.setColor(pal.textDim);
            stroke.setStrokeWidth(1.3f);
            stroke.setPathEffect(emptyDash);
            float inset = r.width() * 0.1f;
            r2.set(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset);
            c.drawRoundRect(r2, r2.width() * 0.3f, r2.width() * 0.3f, stroke);
            stroke.setPathEffect(null);
            float a = r.width() * 0.16f;
            c.drawLine(cx - a, cy, cx + a, cy, stroke);
            c.drawLine(cx, cy - a, cx, cy + a, stroke);
        }
    }

    /** Icon of a dock slot: the app's, or the first app of a folder. */
    private Bitmap slotIcon(int slot) {
        if (slot < 0 || slot >= MAX_SLOTS) return null;
        String key = slotApp[slot];
        if (key == null && slotFolderApps[slot] != null && slotFolderApps[slot].length > 0) {
            key = slotFolderApps[slot][0];
        }
        return key == null ? null : icons.get(key);
    }

    /** A dock folder: a rounded tile holding up to four mini app icons in a 2x2 grid. */
    private void drawFolder(Canvas c, int slot, boolean pressed, int flags) {
        String[] apps = slotFolderApps[slot];
        float pad = r.width() * 0.12f;
        float l = r.left + pad, t = r.top + pad, rr = r.right - pad, b = r.bottom - pad;
        float inner = rr - l;
        fill.setColor(pal.cardDrag);
        c.drawRoundRect(l, t, rr, b, inner * 0.22f, inner * 0.22f, fill);
        stroke.setColor(pal.stroke);
        stroke.setStrokeWidth(1f);
        c.drawRoundRect(l, t, rr, b, inner * 0.22f, inner * 0.22f, stroke);

        int n = apps == null ? 0 : Math.min(apps.length, 4);
        if (n == 0) {
            // Empty folder: a plus hints that it is ready for its first app.
            stroke.setColor(pal.accent);
            stroke.setStrokeWidth(1.6f);
            float a = inner * 0.18f;
            float mx = l + inner / 2f, my = t + inner / 2f;
            c.drawLine(mx - a, my, mx + a, my, stroke);
            c.drawLine(mx, my - a, mx, my + a, stroke);
        }
        float gap = inner * 0.08f;
        float cell = (inner - gap) / 2f;
        bitmapPaint.setAlpha(pressed ? 200 : ((flags & UI_DRAG_SOURCE) != 0 ? 70 : 255));
        for (int i = 0; i < n; i++) {
            int col = i % 2;
            int row = i / 2;
            float cx = l + gap / 2f + col * (cell + gap) + cell / 2f;
            float cy = t + gap / 2f + row * (cell + gap) + cell / 2f;
            Bitmap icon = icons.get(apps[i]);
            float hs = cell * 0.46f;
            if (icon != null) {
                r2.set(cx - hs, cy - hs, cx + hs, cy + hs);
                c.drawBitmap(icon, null, r2, bitmapPaint);
            } else {
                fill.setColor(pal.placeholder);
                c.drawCircle(cx, cy, hs, fill);
            }
        }
        bitmapPaint.setAlpha(255);
    }

    private void drawDrawerButton(Canvas c, boolean pressed) {
        fill.setColor(pressed ? pal.accentPressed : pal.accent);
        float cx = r.centerX(), cy = r.centerY();
        c.drawCircle(cx, cy, r.width() / 2f, fill);
        fill.setColor(pal.ink);
        float step = r.width() * 0.2f;
        for (int row = -1; row <= 1; row++) {
            for (int col = -1; col <= 1; col++) {
                c.drawCircle(cx + col * step, cy + row * step, r.width() * 0.05f, fill);
            }
        }
    }

    private void drawNavButton(Canvas c, int kind, boolean pressed) {
        fill.setColor(pressed ? pal.pressedFill : pal.nav);
        float cx = r.centerX(), cy = r.centerY();
        float rad = r.width() / 2f;
        c.drawCircle(cx, cy, rad, fill);
        stroke.setColor(pal.text);
        stroke.setStrokeWidth(1.8f);
        if (kind == 2) {
            // Overview: four corner brackets.
            float a = rad * 0.55f, k = rad * 0.28f;
            for (int sx = -1; sx <= 1; sx += 2) {
                for (int sy = -1; sy <= 1; sy += 2) {
                    float px = cx + sx * a, py = cy + sy * a;
                    c.drawLine(px, py, px - sx * k, py, stroke);
                    c.drawLine(px, py, px, py - sy * k, stroke);
                }
            }
        } else {
            // Recent: clock face.
            float a = rad * 0.5f;
            c.drawCircle(cx, cy, a, stroke);
            c.drawLine(cx, cy, cx, cy - a * 0.65f, stroke);
            c.drawLine(cx, cy, cx + a * 0.5f, cy + a * 0.2f, stroke);
        }
    }

    private void drawTool(Canvas c, int tool, boolean pressed, boolean on) {
        fill.setColor(pressed ? pal.pressedFill : pal.pill);
        float rad = r.height() / 2f;
        c.drawRoundRect(r, rad, rad, fill);
        boolean remove = tool == 3;
        boolean preview = tool == 4;
        int accent = remove ? 0xFFE5766B : (preview ? (on ? pal.accent : pal.textDim) : pal.text);
        stroke.setColor(remove ? 0xFFE5766B : (preview && on ? pal.accent : pal.stroke));
        stroke.setStrokeWidth(1f);
        c.drawRoundRect(r, rad, rad, stroke);
        centered.setTextSize(12f);
        centered.setColor(accent);
        float ty = r.centerY() + 4.2f;
        String label = L.t(TOOL_LABEL[tool]);
        c.drawText(label, r.centerX(), ty, centered);
        if (preview && !on) {
            // Preview hidden for this card: strike the label through.
            float half = centered.measureText(label) / 2f;
            stroke.setColor(pal.textDim);
            stroke.setStrokeWidth(1.4f);
            c.drawLine(r.centerX() - half, ty - 3.6f, r.centerX() + half, ty - 3.6f, stroke);
        }
        centered.setColor(pal.text);
    }

    /** Round "eye" button in the selected card's top-right corner: tap to show/hide its preview. */
    private void drawCardButton(Canvas c, boolean on) {
        float cx = r.centerX(), cy = r.centerY(), rad = r.width() / 2f;
        fill.setColor(pal.cardButton);
        c.drawCircle(cx, cy, rad, fill);
        int color = on ? pal.accent : pal.textDim;
        stroke.setColor(color);
        stroke.setStrokeWidth(1.6f);
        c.drawCircle(cx, cy, rad, stroke);
        float ew = rad * 0.62f, eh = rad * 0.36f;
        r2.set(cx - ew, cy - eh, cx + ew, cy + eh);
        c.drawOval(r2, stroke);
        fill.setColor(color);
        c.drawCircle(cx, cy, rad * 0.17f, fill);
        if (!on) {
            float d = rad * 0.5f;
            stroke.setStrokeWidth(2f);
            c.drawLine(cx - d, cy + d, cx + d, cy - d, stroke);
        }
    }
}
