#!/usr/bin/env python3
"""Candidate change under evaluation: Paint state differential in drawTextRun.

The change is applied to an **isolated copy** of the frozen TerminalRenderer
source; the worktree and the pinned baseline tree are never modified. The copy
is renamed to a distinct class in the same package (``com.termux.view``) so the
baseline and the candidate can be loaded side by side in a single dex and a
single process: the pixel gate then compares two *different* implementations
instead of comparing a class with itself.

What the candidate changes
--------------------------
Frozen ``drawTextRun`` sets five Paint properties unconditionally for every
glyph run:

    mTextPaint.setFakeBoldText(bold);
    mTextPaint.setUnderlineText(underline);
    mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
    mTextPaint.setStrikeThruText(strikeThrough);
    mTextPaint.setColor(foreColor);

plus `setColor` for the background rect and the cursor rect. The candidate
routes all seven through value-differential helpers backed by a cached tuple
(color, bold, underline, skewX, strikeThru) and a ``mPaintStateValid`` flag
that starts false, so the first run that actually reaches the glyph block
forces every setter. A run whose text is INVISIBLE never reaches that block and
therefore never validates the text flags: the next visible run re-applies them.

Equivalence argument (by construction): the last value applied to each Paint
property within a drawTextRun is unchanged — background color, then cursor
color, then the five text properties — so the Paint state handed to
``canvas.drawTextRun`` is identical. ``run.py`` still proves it per pixel.

Targeted negative control
-------------------------
``break_bold_guard`` keeps the candidate's guard but drops the setter call when
the value actually changes, i.e. exactly the bug a differential refactor can
introduce ("the guard says unchanged"). Pixels must diverge wherever bold
changes hands. On a workload whose runs never toggle bold it is a no-op, which
is itself why the attrs workload exists.
"""

CLASS_BASE = "TerminalRenderer"
CAND_CLASS = "TerminalRendererCand"
BROKEN_CLASS = "TerminalRendererCandBroken"

DECL_OLD = "public final class %s {" % CLASS_BASE
CTOR_OLD = "    public %s(int textSize, Typeface typeface) {" % CLASS_BASE

FIELDS_ANCHOR = """    /** Number of rows skipped by the last render (diagnostics/observability only). */
    private int lastSkippedRowCount;
"""

FIELDS_INJECT = FIELDS_ANCHOR + """
    // ---- LAB CANDIDATE: paint state differential (isolated copy, never the worktree) ----
    // Invariant: every mutation of mTextPaint in this class goes through one of the
    // five helpers below, so once mPaintStateValid is set the cached tuple
    // (color, bold, underline, skewX, strikeThru) equals the Paint's real state.
    // It starts false and is only set at the end of the glyph block: a run that
    // paints just a background/cursor rect, or an INVISIBLE run, never claims the
    // text flags were applied.
    private boolean mPaintStateValid;
    private int mPaintColor;
    private boolean mPaintBold;
    private boolean mPaintUnderline;
    private boolean mPaintStrikeThru;
    private float mPaintSkewX;

    long labColorAttempts, labColorIssued;
    long labBoldAttempts, labBoldIssued;
    long labUnderlineAttempts, labUnderlineIssued;
    long labSkewAttempts, labSkewIssued;
    long labStrikeAttempts, labStrikeIssued;

    public void labPaintReset() {
        labColorAttempts = labColorIssued = 0;
        labBoldAttempts = labBoldIssued = 0;
        labUnderlineAttempts = labUnderlineIssued = 0;
        labSkewAttempts = labSkewIssued = 0;
        labStrikeAttempts = labStrikeIssued = 0;
    }

    public String labPaintReport() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("color_attempts=").append(labColorAttempts)
          .append("\\tcolor_issued=").append(labColorIssued)
          .append("\\tbold_attempts=").append(labBoldAttempts)
          .append("\\tbold_issued=").append(labBoldIssued)
          .append("\\tunderline_attempts=").append(labUnderlineAttempts)
          .append("\\tunderline_issued=").append(labUnderlineIssued)
          .append("\\tskew_attempts=").append(labSkewAttempts)
          .append("\\tskew_issued=").append(labSkewIssued)
          .append("\\tstrike_attempts=").append(labStrikeAttempts)
          .append("\\tstrike_issued=").append(labStrikeIssued);
        return sb.toString();
    }

    private void labSetColor(int color) {
        labColorAttempts++;
        if (mPaintStateValid && mPaintColor == color) return;
        mTextPaint.setColor(color);
        mPaintColor = color;
        labColorIssued++;
    }

    private void labSetBold(boolean bold) {
        labBoldAttempts++;
        if (mPaintStateValid && mPaintBold == bold) return;
        mTextPaint.setFakeBoldText(bold);
        mPaintBold = bold;
        labBoldIssued++;
    }

    private void labSetUnderline(boolean underline) {
        labUnderlineAttempts++;
        if (mPaintStateValid && mPaintUnderline == underline) return;
        mTextPaint.setUnderlineText(underline);
        mPaintUnderline = underline;
        labUnderlineIssued++;
    }

    private void labSetSkewX(float skewX) {
        labSkewAttempts++;
        if (mPaintStateValid && mPaintSkewX == skewX) return;
        mTextPaint.setTextSkewX(skewX);
        mPaintSkewX = skewX;
        labSkewIssued++;
    }

    private void labSetStrikeThru(boolean strikeThru) {
        labStrikeAttempts++;
        if (mPaintStateValid && mPaintStrikeThru == strikeThru) return;
        mTextPaint.setStrikeThruText(strikeThru);
        mPaintStrikeThru = strikeThru;
        labStrikeIssued++;
    }
"""

BG_COLOR_OLD = """            // Only draw non-default background.
            mTextPaint.setColor(backColor);
"""

BG_COLOR_NEW = """            // Only draw non-default background.
            labSetColor(backColor);
"""

CURSOR_COLOR_OLD = """            mTextPaint.setColor(cursor);
"""

CURSOR_COLOR_NEW = """            labSetColor(cursor);
"""

TEXT_FLAGS_OLD = """            mTextPaint.setFakeBoldText(bold);
            mTextPaint.setUnderlineText(underline);
            mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
            mTextPaint.setStrikeThruText(strikeThrough);
            mTextPaint.setColor(foreColor);
"""

TEXT_FLAGS_NEW = """            labSetBold(bold);
            labSetUnderline(underline);
            labSetSkewX(italic ? -0.35f : 0.f);
            labSetStrikeThru(strikeThrough);
            labSetColor(foreColor);
            mPaintStateValid = true;
"""

# Helpers that mutate the Paint; the only allowed `mTextPaint.set*` call sites
# besides the constructor. Used by the coverage assertion below.
HELPER_SETTERS = (
    "mTextPaint.setColor(color);",
    "mTextPaint.setFakeBoldText(bold);",
    "mTextPaint.setUnderlineText(underline);",
    "mTextPaint.setTextSkewX(skewX);",
    "mTextPaint.setStrikeThruText(strikeThru);",
)
CTOR_SETTERS = (
    "mTextPaint.setTypeface(typeface);",
    "mTextPaint.setAntiAlias(true);",
    "mTextPaint.setTextSize(textSize);",
)

BOLD_HELPER_OLD = """    private void labSetBold(boolean bold) {
        labBoldAttempts++;
        if (mPaintStateValid && mPaintBold == bold) return;
        mTextPaint.setFakeBoldText(bold);
        mPaintBold = bold;
        labBoldIssued++;
    }
"""

BOLD_HELPER_BROKEN = """    private void labSetBold(boolean bold) {
        labBoldAttempts++;
        if (mPaintStateValid && mPaintBold == bold) return;
        // NEGATIVE CONTROL (isolated lab copy): the guard stays correct but the
        // setter call is dropped when the value actually changes. The cached
        // state is still updated, so the renderer believes it applied bold.
        mPaintBold = bold;
        labBoldIssued++;
    }
"""


class CandidateError(Exception):
    pass


def _replace_once(text, old, new, label):
    count = text.count(old)
    if count != 1:
        raise CandidateError("anchor %r matched %d times (expected exactly 1)" % (label, count))
    return text.replace(old, new)


def _rename(text, new_class, label):
    """Rename the class (and its constructor) inside the isolated copy only."""
    if text.count(CLASS_BASE) != 2:
        raise CandidateError("class name %r appears %d times in the frozen source, expected 2 "
                             "(declaration + constructor)" % (CLASS_BASE, text.count(CLASS_BASE)))
    text = _replace_once(text, DECL_OLD, "public final class %s {" % new_class, label + ":decl")
    text = _replace_once(text, CTOR_OLD, "    public %s(int textSize, Typeface typeface) {" % new_class,
                         label + ":ctor")
    if CLASS_BASE in text and new_class not in text:
        raise CandidateError("rename left %r behind" % CLASS_BASE)
    # The old simple name must only survive inside the new one.
    for line in text.splitlines():
        if CLASS_BASE in line and new_class not in line:
            raise CandidateError("stray reference to %r: %r" % (CLASS_BASE, line.strip()))
    return text


def _assert_paint_coverage(text):
    """Every Paint setter must be either the constructor's or a candidate helper."""
    for needle in HELPER_SETTERS + CTOR_SETTERS:
        if text.count(needle) != 1:
            raise CandidateError("expected exactly one %r, found %d"
                                 % (needle, text.count(needle)))
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("mTextPaint.set") and stripped not in HELPER_SETTERS + CTOR_SETTERS:
            raise CandidateError("unaccounted Paint setter: %r" % stripped)
    for marker in ("mPaintStateValid", "labPaintReset()", "labPaintReport()"):
        if marker not in text:
            raise CandidateError("candidate marker missing: %r" % marker)


def apply_paint_state(text, new_class=CAND_CLASS):
    """Return (candidate source, applied step labels)."""
    steps = []
    text = _rename(text, new_class, new_class)
    steps.append("rename:%s" % new_class)
    text = _replace_once(text, FIELDS_ANCHOR, FIELDS_INJECT, "fields+helpers")
    steps.append("fields+helpers")
    text = _replace_once(text, BG_COLOR_OLD, BG_COLOR_NEW, "bg-setcolor")
    steps.append("bg-setcolor")
    text = _replace_once(text, CURSOR_COLOR_OLD, CURSOR_COLOR_NEW, "cursor-setcolor")
    steps.append("cursor-setcolor")
    text = _replace_once(text, TEXT_FLAGS_OLD, TEXT_FLAGS_NEW, "text-flags")
    steps.append("text-flags")
    _assert_paint_coverage(text)
    steps.append("coverage-assert")
    return text, steps


def break_bold_guard(text):
    """Targeted negative control on an already-patched candidate source."""
    text = _replace_once(text, BOLD_HELPER_OLD, BOLD_HELPER_BROKEN, "break-bold-guard")
    if "mTextPaint.setFakeBoldText(bold)" in text:
        raise CandidateError("bold setter still reachable after the break")
    return text, ["break-bold-guard"]
