#!/usr/bin/env python3
"""
Offline sanity check for the geometric hand-pose recogniser.

This is a faithful Python mirror of `ml/PoseRecognizer.kt`. It builds synthetic
21-landmark hands for every built-in pose (open palm, fist, peace, three fingers,
thumbs up, point, pinch), in several hand sizes / positions / rotations, and checks
that the same thresholds used on the device return the expected pose.

The synthetic hands are a *model* of a hand (proportions taken from the MediaPipe
landmark layout, wrist at the bottom, fingers pointing up); this validates the
geometry and the index bookkeeping, not a promise about a real hand in real light.
Run: python3 tools/validate_poses.py
"""
import math

# ---------------------------------------------------------------- hand model

# Normalised proportions (hand size = wrist -> middle MCP distance).
FINGER_LEN = {"index": 0.22, "middle": 0.24, "ring": 0.22, "pinky": 0.19}
MCP = {5: (-0.04, -0.28), 9: (0.0, -0.30), 13: (0.04, -0.28), 17: (0.08, -0.24)}
WRIST = (0.0, 0.0)
# Thumb extended: away from the palm. Tucked: folded over the palm.
THUMB_EXT = [(0.0, -0.08), (-0.12, -0.16), (-0.22, -0.24), (-0.32, -0.31)]
THUMB_TUCK = [(0.0, -0.08), (-0.09, -0.13), (-0.10, -0.19), (-0.04, -0.24)]

FINGER_IDS = {
    "index": (5, 6, 7, 8),
    "middle": (9, 10, 11, 12),
    "ring": (13, 14, 15, 16),
    "pinky": (17, 18, 19, 20),
}


def make_hand(extended, thumb_extended, rotate=0.0, scale=1.0, offset=(0.5, 0.5)):
    """Builds 21 (x, y) landmarks. `extended` is a set of finger names."""
    pts = [None] * 21
    pts[0] = WRIST
    for mcp, (mx, my) in MCP.items():
        pts[mcp] = (WRIST[0] + mx, WRIST[1] + my)
    for name, (mcp, pip, dip, tip) in FINGER_IDS.items():
        mx, my = pts[mcp]
        length = FINGER_LEN[name]
        if name in extended:
            pts[pip] = (mx, my - length * 0.40)
            pts[dip] = (mx, my - length * 0.72)
            pts[tip] = (mx, my - length)
        else:
            # Curled: the tip folds back towards the palm, just past the MCP.
            pts[pip] = (mx, my - length * 0.34)
            pts[dip] = (mx + length * 0.10, my - length * 0.16)
            pts[tip] = (mx + length * 0.06, my - length * 0.02)
    thumb = THUMB_EXT if thumb_extended else THUMB_TUCK
    for i, off in zip((1, 2, 3, 4), thumb):
        pts[i] = (WRIST[0] + off[0], WRIST[1] + off[1])

    # rotate + scale + translate into image space (y down)
    c, s = math.cos(rotate), math.sin(rotate)
    out = []
    for (x, y) in pts:
        rx = x * c - y * s
        ry = x * s + y * c
        # the model already uses image orientation (y grows downwards)
        out.append((offset[0] + rx * scale, offset[1] + ry * scale))
    return out


# ---------------------------------------------------------------- recogniser

def dist(a, b):
    return math.hypot(a[0] - b[0], a[1] - b[1])


def straightness(a, b, c):
    v1 = (a[0] - b[0], a[1] - b[1])
    v2 = (c[0] - b[0], c[1] - b[1])
    n1 = math.hypot(*v1) or 1e-6
    n2 = math.hypot(*v2) or 1e-6
    cosv = max(-1.0, min(1.0, (v1[0] * v2[0] + v1[1] * v2[1]) / (n1 * n2)))
    return math.acos(cosv) / math.pi


def ramp(v, lo, hi):
    return max(0.0, min(1.0, (v - lo) / (hi - lo)))


def finger_score(p, wrist, mcp, pip, tip):
    d_pip = dist(wrist, p[pip]) or 1e-4
    reach = dist(wrist, p[tip]) / d_pip
    straight = straightness(p[mcp], p[pip], p[tip])
    return 0.62 * ramp(reach, 1.06, 1.42) + 0.38 * ramp(straight, 0.62, 0.90)


def thumb_score(p, scale):
    to_index = dist(p[4], p[5]) / scale
    to_pinky = dist(p[4], p[17]) / scale
    straight = straightness(p[2], p[3], p[4])
    return (0.45 * ramp(to_index, 0.26, 0.60)
            + 0.35 * ramp(to_pinky, 0.80, 1.15)
            + 0.20 * ramp(straight, 0.60, 0.86))


EXTENDED = 0.5
MIN_CONFIDENCE = 0.55


def read(p):
    scale = dist(p[0], p[9]) or 1e-4
    fingers = [thumb_score(p, scale)]
    for name in ("index", "middle", "ring", "pinky"):
        mcp, pip, dip, tip = FINGER_IDS[name]
        fingers.append(finger_score(p, p[0], mcp, pip, tip))
    t, i, m, r, k = fingers
    curl = lambda v: 1.0 - v
    cand = {}
    cand["open_palm"] = min(t, i, m, r, k)
    thumb_up = p[4][1] < p[0][1] - 0.08 * scale and \
        abs(p[4][1] - p[2][1]) > 0.35 * abs(p[4][0] - p[2][0])
    thumb_up_strength = ramp(t, EXTENDED, 0.9) if thumb_up else 0.0
    fist_curl = min(curl(i), curl(m), curl(r), curl(k))
    cand["fist"] = fist_curl * (1.0 - 0.75 * thumb_up_strength)
    cand["peace"] = min(i, m, curl(r), curl(k))
    cand["three_up"] = min(i, m, r, curl(k))
    cand["point_up"] = min(curl(m), curl(r), curl(k)) * i
    cand["thumbs_up"] = min(t, fist_curl) * (1.0 if thumb_up else 0.40)
    tip_gap = dist(p[4], p[8]) / scale
    others = sum(1 for v in (m, r, k) if v >= EXTENDED)
    if others >= 1:
        cand["pinch"] = min(ramp(0.62 - tip_gap, 0.0, 0.30), max(m, max(r, k)))
    best = max(cand, key=lambda key: cand[key])
    conf = min(1.0, cand[best])
    return ("none" if conf < MIN_CONFIDENCE else best), conf, fingers, cand


def pinch_hand(extended_rest=True):
    """Thumb tip touching the index tip, other fingers open."""
    p = make_hand({"middle", "ring", "pinky"}, thumb_extended=True)
    tip8 = p[8]
    p[4] = (tip8[0] + 0.02, tip8[1] + 0.01)
    return p


CASES = [
    ("open_palm", make_hand({"index", "middle", "ring", "pinky"}, True)),
    ("fist", make_hand(set(), False)),
    ("peace", make_hand({"index", "middle"}, False)),
    ("three_up", make_hand({"index", "middle", "ring"}, False)),
    ("thumbs_up", make_hand(set(), True)),
    ("point_up", make_hand({"index"}, False)),
    ("pinch", pinch_hand()),
]

VARIANTS = [
    ("upright", dict()),
    ("rotated +12°", dict(rotate=0.21)),
    ("rotated -12°", dict(rotate=-0.21)),
    ("small + corner", dict(scale=0.42, offset=(0.28, 0.72))),
    ("large + corner", dict(scale=0.9, offset=(0.7, 0.42))),
]


def noisy(pts, sigma, rng):
    return [(x + rng.gauss(0, sigma), y + rng.gauss(0, sigma)) for (x, y) in pts]


def noise_report(trials=25, sigma=0.012):
    """Realistic landmark jitter: 1.2% of the hand size, like MediaPipe on a phone."""
    import random
    rng = random.Random(7)
    print(f"Noise robustness (sigma = {sigma} hand-size units, {trials} trials per pose)")
    total_fail = 0
    for name, base in CASES:
        ok = 0
        wrong = {}
        for _ in range(trials):
            pts = pinch_hand() if name == "pinch" else make_hand(
                {f for f in FINGER_IDS if _extended(base, f)}, _thumb_extended(base)
            )
            pose, conf, _, _ = read(noisy(pts, sigma, rng))
            if pose == name:
                ok += 1
            else:
                wrong[pose] = wrong.get(pose, 0) + 1
        total_fail += trials - ok
        detail = ", ".join(f"{k}:{v}" for k, v in sorted(wrong.items())) or "-"
        print(f"  {name:10s} {ok:3d}/{trials}  misreads: {detail}")
    return total_fail


def main():
    failures = 0
    for name, base in CASES:
        for label, kw in VARIANTS:
            pts = make_hand(
                {f for f in FINGER_IDS if _extended(base, f)},
                _thumb_extended(base),
                **kw,
            ) if name != "pinch" else _transform(pinch_hand(), **kw)
            pose, conf, fingers, cand = read(pts)
            ok = pose == name
            if not ok:
                failures += 1
            print(
                f"{'PASS' if ok else 'FAIL'}  {name:10s} {label:16s} -> {pose:10s} "
                f"conf={conf:.2f} fingers=" + ",".join(f"{v:.2f}" for v in fingers)
            )
            if not ok:
                top = sorted(cand.items(), key=lambda kv: -kv[1])[:3]
                print("      candidates:", ", ".join(f"{k}={v:.2f}" for k, v in top))
    print()
    print(f"{failures} failure(s) out of {len(CASES) * len(VARIANTS)} checks")
    print()
    noise_failures = noise_report()
    return 1 if failures or noise_failures else 0


# helpers to rebuild a hand from an existing landmark list for transformations
def _extended(base, finger):
    mcp, pip, dip, tip = FINGER_IDS[finger]
    # a finger counts as extended in the base model when its tip is clearly past the pip
    return dist(base[0], base[tip]) / (dist(base[0], base[pip]) or 1e-4) > 1.25


def _thumb_extended(base):
    return dist(base[4], base[5]) / (dist(base[0], base[9]) or 1e-4) > 0.5


def _transform(pts, rotate=0.0, scale=1.0, offset=(0.5, 0.5)):
    cx, cy = 0.5, 0.5
    c, s = math.cos(rotate), math.sin(rotate)
    out = []
    for (x, y) in pts:
        dx, dy = x - cx, y - cy
        rx = dx * c - dy * s
        ry = dx * s + dy * c
        out.append((offset[0] + rx * scale, offset[1] + ry * scale))
    return out


if __name__ == "__main__":
    raise SystemExit(main())
