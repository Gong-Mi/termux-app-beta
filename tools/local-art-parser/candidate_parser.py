#!/usr/bin/env python3
"""Candidate change under evaluation: bulk plain-ASCII fast path in processChunk.

Isolated copy pattern (same as candidate.py / candidate_atlas.py): the frozen
TerminalEmulator is copied and renamed to TerminalEmulatorCand in the same
package, so baseline and candidate live in one dex as distinct classes.

Baseline per printable byte: processByte -> processCodePoint (state dispatch +
counters) -> switch default -> emitCodePoint. The candidate, only when no UTF-8
sequence is pending, no escape sequence is open, and DEC line-drawing remap is
off, runs a printable-ASCII run through emitCodePoint directly, recording the
same two step counters (codePointCall + plainEmitted) per character. Every other
byte takes the original path unchanged.

Equivalence oracles: final transcript text, cursor position, and the FULL
production step-counter snapshot must be identical between the two
implementations on every workload; the counter check is what makes "same text"
not enough (different work could land on the same text).

Negative control: ``break_counter_parity`` drops recordCodePointCall from the
bulk path — counters must diverge, proving the parity gate can see the bulk path.
"""

CLASS_BASE = "TerminalEmulator"
DECL_ANCHOR = "public final class %s {" % CLASS_BASE

CHUNK_OLD = """    private void processChunk(byte[] buffer, int start, int end) {
        for (int i = start; i < end; i++) {
            processByte(buffer[i]);
        }
    }"""

CHUNK_NEW = '''    private void processChunk(byte[] buffer, int start, int end) {
        int i = start;
        while (i < end) {
            byte b = buffer[i];
            if (mEscapeState == ESC_NONE && mUtf8ToFollow == 0
                    && !(mUseLineDrawingUsesG0 ? mUseLineDrawingG0 : mUseLineDrawingG1)
                    && b >= 32 && b < 127) {
                // LAB CANDIDATE: bulk plain-ASCII run, same emitCodePoint semantics.
                int runEnd = i;
                while (runEnd < end && buffer[runEnd] >= 32 && buffer[runEnd] < 127) runEnd++;
                for (; i < runEnd; i++) {
                    mAppendStepMetrics.recordCodePointCall();
                    emitCodePoint(buffer[i]);
                }
            } else {
                processByte(b);
                i++;
            }
        }
    }'''

COUNTER_CALL = "                    mAppendStepMetrics.recordCodePointCall();"


def _replace_once(source, old, new, label):
    count = source.count(old)
    if count != 1:
        raise SystemExit("parser transform anchor %s not unique: %d" % (label, count))
    return source.replace(old, new)


def apply_bulk_ascii(source, class_name):
    steps = []
    out = _replace_once(source, DECL_ANCHOR, "public class %s {" % class_name, "class-decl")
    steps.append("class-decl")
    out = _replace_once(out, "    public TerminalEmulator(TerminalOutput", 
                        "    public %s(TerminalOutput" % class_name, "ctor")
    steps.append("ctor")
    out = _replace_once(out, CHUNK_OLD, CHUNK_NEW, "chunk-loop")
    steps.append("chunk-loop")
    return out, steps


def break_counter_parity(source):
    """Drop recordCodePointCall from the bulk path: counters must diverge."""
    body = CHUNK_NEW.replace(COUNTER_CALL + "\n", "")
    out = _replace_once(source, CHUNK_NEW, body, "counter-parity-negative-control")
    return out, ["counter-parity-negative-control"]
