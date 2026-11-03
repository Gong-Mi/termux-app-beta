#!/usr/bin/env python3
"""Candidate change under evaluation: glyph atlas in drawTextRun.

The change is applied to an **isolated copy** of the frozen TerminalRenderer
source; the worktree and the pinned baseline tree are never modified. Same
package rename trick as candidate.py: baseline and candidate live in one dex as
distinct classes, so the pixel gate compares two different implementations.

What the candidate changes
--------------------------
Frozen ``drawTextRun`` ends with one ``canvas.drawTextRun`` per style run; each
call pays native shaping. The candidate keeps a per-(codepoint, color, flags)
cache of pre-rasterized glyph tiles and draws them with ``canvas.drawBitmap``
at integer cell offsets. Runs containing any glyph whose WcWidth is not exactly
1 fall back to the original drawTextRun unchanged, so wide/ambiguous cells are
pixel-identical by construction.

Coordinate argument: cell left = startColumn * mFontWidth is integral when
mFontWidth is integral (Roboto 15.0), and the baseline is constant per row, so
the tile rasterization phase matches the direct draw exactly. The pixel gate
adjudicates; if AA/hinting differs, equiv fails and the candidate is rejected.

Negative control: ``break_antialias`` creates tiles with anti-alias disabled —
pixels must diverge wherever a glyph has curved edges, i.e. everywhere.
"""

CLASS_BASE = "TerminalRenderer"

DECL_ANCHOR = "public final class %s {" % CLASS_BASE
CTOR_ANCHOR = "    public %s(int textSize, Typeface typeface) {" % CLASS_BASE

GLYPH_CALL_OLD = ("            canvas.drawTextRun(text, startCharIndex, runWidthChars, "
                  "startCharIndex, runWidthChars, left, y - mFontLineSpacingAndAscent, "
                  "false, mTextPaint);")
GLYPH_CALL_NEW = ("            labDrawRunAtlas(canvas, text, startCharIndex, runWidthChars, "
                  "left, y - mFontLineSpacingAndAscent, foreColor);")

INJECT_ANCHOR = "    public float getFontWidth() {"

ATLAS_BODY = '''    // ---- LAB CANDIDATE: glyph atlas (isolated copy, never the worktree) ----
    private final java.util.HashMap<Long, android.graphics.Bitmap> labAtlas = new java.util.HashMap<>();
    private android.graphics.Paint labTilePaint;
    long labAtlasHits, labAtlasMisses, labAtlasFallbacks;

    public void labPaintReset() { labAtlasHits = labAtlasMisses = labAtlasFallbacks = 0; }
    public String labPaintReport() {
        return "atlas_hits=" + labAtlasHits + "\\tatlas_misses=" + labAtlasMisses
            + "\\tatlas_fallbacks=" + labAtlasFallbacks + "\\tatlas_tiles=" + labAtlas.size();
    }

    private android.graphics.Bitmap labGlyphTile(int cp, int foreColor, long flags) {
        long key = ((long) foreColor << 32) ^ (cp & 0xFFFFFFL) ^ (flags << 56);
        android.graphics.Bitmap tile = labAtlas.get(key);
        if (tile != null) { labAtlasHits++; return tile; }
        labAtlasMisses++;
        if (labAtlas.size() > 512) labAtlas.clear();
        if (labTilePaint == null) labTilePaint = new android.graphics.Paint(mTextPaint);
        else labTilePaint.set(mTextPaint);
        int tileW = Math.max(1, (int) Math.ceil(mFontWidth));
        int tileH = Math.max(1, mFontLineSpacing);
        tile = android.graphics.Bitmap.createBitmap(tileW, tileH, android.graphics.Bitmap.Config.ARGB_8888);
        tile.eraseColor(0);
        android.graphics.Canvas tc = new android.graphics.Canvas(tile);
        char[] one = Character.toChars(cp);
        tc.drawTextRun(one, 0, one.length, 0, one.length, 0.f, (float) mFontAscent, false, labTilePaint);
        labAtlas.put(key, tile);
        return tile;
    }

    private void labDrawRunAtlas(Canvas canvas, char[] text, int startCharIndex, int runWidthChars,
                                 float left, float baselineY, int foreColor) {
        int end = startCharIndex + runWidthChars;
        for (int j = startCharIndex; j < end; j += Character.charCount(Character.codePointAt(text, j, end))) {
            int cpw = Character.codePointAt(text, j, end);
            if (Character.isHighSurrogate(text[j]) || com.termux.terminal.WcWidth.width(cpw) != 1) {
                labAtlasFallbacks++;
                canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex,
                                   runWidthChars, left, baselineY, false, mTextPaint);
                return;
            }
        }
        final boolean bold = mTextPaint.isFakeBoldText();
        final boolean underline = mTextPaint.isUnderlineText();
        final boolean strike = mTextPaint.isStrikeThruText();
        final boolean italic = mTextPaint.getTextSkewX() != 0.f;
        long flags = (bold ? 1 : 0) | (underline ? 2 : 0) | (italic ? 4 : 0) | (strike ? 8 : 0);
        int colOff = 0;
        for (int j = startCharIndex; j < end; j++) {
            int cp = text[j];
            android.graphics.Bitmap tile = labGlyphTile(cp, foreColor, flags);
            canvas.drawBitmap(tile, left + colOff * mFontWidth, baselineY - mFontAscent, null);
            colOff++;
        }
    }

'''

BROKEN_ANTIALIAS_OLD = "        else labTilePaint.set(mTextPaint);"
BROKEN_ANTIALIAS_NEW = "        else labTilePaint.set(mTextPaint);\n        labTilePaint.setAntiAlias(false); // NEGATIVE CONTROL: tiles without AA must differ"


def _replace_once(source, old, new, label):
    count = source.count(old)
    if count != 1:
        raise SystemExit("atlas transform anchor %s not unique: %d" % (label, count))
    return source.replace(old, new)


def apply_atlas(source, class_name):
    """Frozen TerminalRenderer source -> isolated atlas candidate source."""
    steps = []
    out = _replace_once(source, DECL_ANCHOR, "public final class %s {" % class_name, "class-decl")
    steps.append("class-decl")
    out = _replace_once(out, CTOR_ANCHOR, "    public %s(int textSize, Typeface typeface) {" % class_name, "ctor")
    steps.append("ctor")
    out = _replace_once(out, GLYPH_CALL_OLD, GLYPH_CALL_NEW, "glyph-call")
    steps.append("glyph-call")
    out = _replace_once(out, INJECT_ANCHOR, ATLAS_BODY + INJECT_ANCHOR, "atlas-inject")
    steps.append("atlas-inject")
    return out, steps


def break_antialias(source):
    """Apply on top of apply_atlas output: tiles rasterized without AA."""
    out = _replace_once(source, BROKEN_ANTIALIAS_OLD, BROKEN_ANTIALIAS_NEW, "aa-negative-control")
    return out, ["aa-negative-control"]
